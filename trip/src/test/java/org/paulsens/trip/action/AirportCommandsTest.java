package org.paulsens.trip.action;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.paulsens.trip.cache.Cached;
import org.paulsens.trip.dynamo.DAO;
import org.paulsens.trip.dynamo.FakeData;
import org.paulsens.trip.model.Airport;
import org.paulsens.trip.model.AuditAction;
import org.paulsens.trip.model.AuditQuery;
import org.paulsens.trip.model.TripEvent;
import org.paulsens.trip.util.TestWaits;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/**
 * The airport list behind a flight's From and To ({@code docs/airports.md}): its codes, the picker's matches and
 * labels, adding an airport and the flight editor's add panel. Codes added here are random three-letter ones
 * starting with Q, which no seeded airport uses.
 */
public class AirportCommandsTest {
    private final AirportCommands airports = new AirportCommands();

    @BeforeClass
    void beforeClass() {
        FakeData.initFakeData();
        FakeData.addFakeData();
    }

    /** A fresh code of the Q range: "Q" and two random letters, not yet in the list. */
    private static String freshCode() {
        for (int tries = 0; tries < 200; tries++) {
            final String id = UUID.randomUUID().toString().replaceAll("[^a-f]", "");
            final String code = ("Q" + id + "AA").substring(0, 3).toUpperCase(Locale.ROOT);
            if (AirportCommands.find(code).isEmpty()) {
                return code;
            }
        }
        throw new IllegalStateException("no free Q code");
    }

    @Test
    public void aCodeIsThreeLettersWhateverIsTypedAroundIt() throws Exception {
        assertEquals(Airport.codeOf(" sjj "), "SJJ");
        assertNull(Airport.codeOf(null));
        assertEquals(Airport.codeIn("SJJ, Sarajevo International"), "SJJ");
        assertEquals(Airport.codeIn(" sea "), "SEA");
        assertNull(Airport.codeIn(null));
        assertTrue(Airport.isCode(" sjj "));
        assertFalse(Airport.isCode("SJ"));
        assertFalse(Airport.isCode("SJJX"));
        assertFalse(Airport.isCode("S1J"));
        assertFalse(Airport.isCode(null));

        final Airport sjj = new Airport(" sjj ", " Sarajevo International ", " Europe/Sarajevo ", "p1",
                Instant.parse("2026-12-16T10:00:00Z"));
        assertEquals(sjj.code(), "SJJ");
        assertEquals(sjj.label(), "SJJ, Sarajevo International");
        assertEquals(sjj.zone(), "Europe/Sarajevo");
        final ObjectMapper mapper = DAO.createObjectMapper();
        final String json = mapper.writeValueAsString(sjj);
        assertFalse(json.contains("label"), "only the five fields are stored: " + json);
        assertEquals(mapper.readValue(json, Airport.class), sjj);
    }

    @Test
    public void thePickerOffersCodesThatStartWithTheTextFirstThenNames() {
        assertEquals(airports.complete("sj"), List.of("SJJ, Sarajevo International"));
        final List<String> london = airports.complete("london");
        assertTrue(london.containsAll(List.of("LGW, London Gatwick", "LHR, London Heathrow")), london.toString());
        // "l" starts LGW and LHR, and is in many names: the codes come first.
        final List<String> l = airports.complete("L");
        assertTrue(l.get(0).startsWith("L") && l.get(1).startsWith("L"), l.toString());
        assertTrue(l.size() <= AirportCommands.MAX_MATCHES);
        assertEquals(airports.complete(" "), List.of());
        assertEquals(airports.complete(null), List.of());
        assertEquals(airports.complete("zzzz"), List.of());
    }

    @Test
    public void aStoredValueReadsAsTheListSaysOrAsItWasStored() {
        assertEquals(AirportCommands.labelOf("SJJ"), "SJJ, Sarajevo International");
        assertEquals(AirportCommands.labelOf(" sjj "), "SJJ, Sarajevo International");
        assertEquals(AirportCommands.labelOf("Lisbon"), "Lisbon");
        assertNull(AirportCommands.labelOf(null));
        assertTrue(AirportCommands.find("SJJ, Sarajevo International").isPresent());
        assertTrue(AirportCommands.find("QQQQ").isEmpty());
    }

    @Test
    public void anAddedAirportIsListedAuditedAndNeverRewritten() throws Exception {
        final String code = freshCode();
        assertNull(airports.add(code.toLowerCase(Locale.ROOT), "Test Field", "Europe/Rome"));
        final Airport stored = DAO.getInstance().getAirport(code, Cached.NO).orElseThrow();
        assertEquals(stored.label(), code + ", Test Field");
        assertEquals(stored.zone(), "Europe/Rome");
        assertTrue(DAO.getInstance().getAirports(Cached.NO).stream().anyMatch(a -> a.code().equals(code)));
        TestWaits.awaitTrue(() -> !DAO.getInstance().getAuditEvents(AuditQuery.builder()
                .action(AuditAction.AIRPORT).text(code).limit(50).build(), Cached.NO).getEvents().isEmpty(),
                "adding an airport is audited");

        // Already listed with the same zone: the stored one is used, nothing refused.
        assertNull(airports.add(code, "Another Name", "Europe/Rome"));
        // With another zone: the stored zone stays, and the person is told so rather than left believing it changed.
        final String otherZone = airports.add(code, "Another Name", "Asia/Tokyo");
        assertTrue(otherZone.contains(code) && otherZone.contains("Rome"), otherZone);
        assertEquals(DAO.getInstance().getAirport(code, Cached.NO).orElseThrow().zone(), "Europe/Rome");

        // The DAO's own refusal of a second create keeps the first row.
        assertFalse(DAO.getInstance().addAirport(new Airport(code, "Third", "Asia/Tokyo", "p", Instant.now())));
        assertEquals(DAO.getInstance().getAirport(code, Cached.YES).orElseThrow().name(), "Test Field");
    }

    @Test
    public void aNameIsOneShortLine() {
        assertTrue(airports.add("QQZ", "x".repeat(AirportCommands.MAX_NAME + 1), "Europe/Rome")
                .contains(String.valueOf(AirportCommands.MAX_NAME)));
        assertTrue(airports.add("QQZ", "Two\nLines", "Europe/Rome").contains("one line"));
        assertTrue(AirportCommands.find("QQZ").isEmpty(), "nothing refused is stored");
    }

    @Test
    public void aFlightTurnedIntoAGroundLegKeepsItsShortRoute() {
        final TripEventForm form = new TripEventForm();
        form.setType(TripEvent.Type.GROUND.name());
        form.setFrom("SJJ, Sarajevo International");
        form.setTo("Medjugorje");
        new TripCommands().retypeEventForm(form);
        assertEquals(form.getFrom(), "SJJ");
        assertEquals(form.getTo(), "Medjugorje", "a place that is not a listed airport stays as typed");
        form.setType(TripEvent.Type.FLIGHT.name());
        form.setFrom("SJJ, Sarajevo International");
        new TripCommands().retypeEventForm(form);
        assertEquals(form.getFrom(), "SJJ, Sarajevo International", "still a flight: the picker's label stays");
    }

    @Test
    public void anIncompleteAirportIsRefusedWithWhatIsWrong() {
        assertTrue(airports.add("QQ", "Name", "Europe/Rome").contains("three-letter code"));
        assertTrue(airports.add("QQZ", " ", "Europe/Rome").contains("name"));
        assertTrue(airports.add("QQZ", "Name", "Rome").contains("time zone"));
        assertTrue(airports.add("QQZ", "Name", null).contains("time zone"));
        assertTrue(AirportCommands.find("QQZ").isEmpty(), "nothing refused is stored");
    }

    @Test
    public void theEditorsPanelFillsTheFieldItWasOpenedFor() {
        final TripEventForm form = new TripEventForm();
        form.setFrom("qxa");
        airports.openAdd(form, TripEventForm.FROM);
        assertEquals(form.getAirportFor(), TripEventForm.FROM);
        assertEquals(form.getNewAirportCode(), "QXA", "a typed code is carried over");
        airports.openAdd(form, "sideways");
        assertEquals(form.getAirportFor(), TripEventForm.FROM, "only From or To");
        airports.openAdd(null, TripEventForm.TO);

        form.setNewAirportName(" ");
        form.setNewAirportZone("Europe/Rome");
        assertFalse(airports.addFor(form));
        assertTrue(form.getAirportProblem().contains("name"));
        assertEquals(form.getAirportFor(), TripEventForm.FROM, "a refusal keeps the panel open");

        final String code = freshCode();
        form.setTo("Lisbon");
        airports.openAdd(form, TripEventForm.TO);
        assertNull(form.getNewAirportCode(), "Lisbon is not a code");
        form.setNewAirportCode(code);
        form.setNewAirportName("Panel Field");
        form.setNewAirportZone("Europe/Rome");
        assertTrue(airports.addFor(form));
        assertEquals(form.getTo(), code + ", Panel Field");
        assertNull(form.getAirportFor(), "the panel closes");
        assertNull(form.getAirportProblem());
        assertFalse(airports.addFor(form), "nothing to add with the panel closed");
        assertFalse(airports.addFor(null));

        airports.openAdd(form, TripEventForm.FROM);
        airports.cancelAdd(form);
        assertNull(form.getAirportFor());
        airports.cancelAdd(null);
    }
}
