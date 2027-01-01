package org.paulsens.trip.action;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.paulsens.trip.audit.RequestContext;
import org.paulsens.trip.content.ReminderDefaults;
import org.paulsens.trip.i18n.Text;
import org.paulsens.trip.model.TripKind;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertNotNull;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertTrue;

/** The reminder wording: the token vocabulary, the unknown-token check, and both renderings. */
public class ReminderTextTest {

    @Test
    public void unknownTokensAreFoundOnceEachInOrder() {
        assertTrue(ReminderText.unknownTokens(null).isEmpty());
        assertTrue(ReminderText.unknownTokens("Hi {{firstName}}, {{ tripTitle }}").isEmpty());
        assertEquals(ReminderText.unknownTokens("{{nope}} {{firstName}} {{other}} {{nope}}"),
                List.of("nope", "other"));
    }

    @Test
    public void theBodyIsEscapedAndTheSubjectIsNot() {
        final Map<String, String> values = Map.of(ReminderText.TRIP_TITLE, "Smith & Sons <Rome>",
                ReminderText.PAYMENT_LINK, "https://x.test/pay?a=1&b=2");
        assertEquals(ReminderText.render("<b>{{tripTitle}}</b> <a href=\"{{paymentLink}}\">pay</a>", values),
                "<b>Smith &amp; Sons &lt;Rome&gt;</b> <a href=\"https://x.test/pay?a=1&amp;b=2\">pay</a>");
        assertEquals(ReminderText.renderPlain("About {{tripTitle}}", values), "About Smith & Sons <Rome>");
    }

    @Test
    public void aKnownTokenWithNoValueIsEmptyAndAnUnknownOneIsLeftAsTyped() {
        assertEquals(ReminderText.render("[{{balanceDue}}] {{typo}} $1", Map.of()), "[] {{typo}} $1");
        assertEquals(ReminderText.render("[{{balanceDue}}]", null), "[]");
        assertEquals(ReminderText.render(null, Map.of()), "");
        assertEquals(ReminderText.renderPlain(null, null), "");
    }

    @Test
    public void everyTokenHasHelpMarkupAndASampleValue() {
        final Map<String, String> samples = ReminderText.sampleValues();
        for (final ReminderText.Token token : ReminderText.TOKENS) {
            assertFalse(Text.get(token.getHelpKey()).startsWith("???"), token.getName());
            assertEquals(token.getMarkup(), "{{" + token.getName() + "}}");
            assertNotNull(samples.get(token.getName()), token.getName());
        }
        assertEquals(samples.size(), ReminderText.TOKENS.size());
    }

    /** The editor's token help was English sentences in the class: a Spanish or Croatian facilitator read English. */
    @Test
    public void tokenHelpIsReadInTheReadersLanguage() {
        for (final ReminderText.Token token : ReminderText.TOKENS) {
            final String english = Text.get(token.getHelpKey());
            assertFalse(english.startsWith("???"), token.getName() + " has no English help");
            for (final String reader : List.of("es", "hr")) {
                final String help = helpFor(reader, token);
                assertFalse(help.isBlank() || help.startsWith("???"), token.getName() + " in " + reader);
                assertFalse(help.equals(english), token.getName() + " is still English for " + reader);
            }
        }
        assertEquals(Text.get(ReminderText.TOKENS.get(0).getHelpKey()),
                "The first name of the person receiving the message.");
        assertEquals(helpFor("es", ReminderText.TOKENS.get(0)), "El nombre de la persona que recibe el mensaje.");
    }

    /**
     * A page that holds one trip reads a token's help for that trip's kind, from the key the token hands it: the
     * list of tokens knows no trip and hands out no sentence, and a page with no trip reads a trip's words.
     */
    @Test
    public void aTokensHelpHasAConferencesWording() {
        final ReminderText.Token title = ReminderText.TOKENS.stream()
                .filter(token -> ReminderText.TRIP_TITLE.equals(token.getName())).findFirst().orElseThrow();
        assertEquals(Text.forKind(null, title.getHelpKey()), "The trip's title.");
        assertEquals(Text.forKind(TripKind.CONFERENCE, title.getHelpKey()), "The conference's title.");
        final ReminderText.Token name = ReminderText.TOKENS.stream()
                .filter(token -> ReminderText.TRAVELER_NAME.equals(token.getName())).findFirst().orElseThrow();
        assertTrue(Text.forKind(TripKind.CONFERENCE, name.getHelpKey()).startsWith("The attendee "));
    }

    private static String helpFor(final String tag, final ReminderText.Token token) {
        return ScopedValue.where(RequestContext.SCOPE, RequestContext.system().withLocale(Locale.forLanguageTag(tag)))
                .call(() -> Text.get(token.getHelpKey()));
    }

    @Test
    public void theStarterTextsUseOnlyKnownTokens() {
        for (final ReminderDefaults.Text text : ReminderDefaults.TEXTS) {
            assertTrue(ReminderText.unknownTokens(text.subject() + text.body()).isEmpty(), text.id());
            assertFalse(text.description().isBlank());
        }
        for (final ReminderDefaults.Suggestion suggestion : ReminderDefaults.SUGGESTIONS) {
            assertNotNull(ReminderDefaults.text(suggestion.templateId()), suggestion.name());
        }
        assertNull(ReminderDefaults.text("no-such-id"));
    }
}
